package org.springboot.troubleticketapi.servicecatalog;

import org.springframework.stereotype.Component;

@Component
public class ServiceCatalog {

    private final ServiceRepository serviceRepository;

    ServiceCatalog(ServiceRepository serviceRepository) {
        this.serviceRepository = serviceRepository;
    }

    public void requireActiveService(Long serviceId, String tenantId) {
        if (!serviceRepository.existsByIdAndTenantIdAndActiveTrue(serviceId, tenantId)) {
            throw new ServiceNotFoundException(serviceId);
        }
    }
}
