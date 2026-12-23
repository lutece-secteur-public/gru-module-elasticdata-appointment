/*
 * Copyright (c) 2002-2022, City of Paris
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 *  1. Redistributions of source code must retain the above copyright notice
 *     and the following disclaimer.
 *
 *  2. Redistributions in binary form must reproduce the above copyright notice
 *     and the following disclaimer in the documentation and/or other materials
 *     provided with the distribution.
 *
 *  3. Neither the name of 'Mairie de Paris' nor 'Lutece' nor the names of its
 *     contributors may be used to endorse or promote products derived from
 *     this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 *
 * License 1.0
 */
package fr.paris.lutece.plugins.elasticdata.modules.appointment.service;

import java.util.List;
import java.util.stream.Collectors;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import fr.paris.lutece.plugins.appointment.business.appointment.AppointmentHome;
import fr.paris.lutece.plugins.elasticdata.business.AbstractDataSource;
import fr.paris.lutece.plugins.elasticdata.business.DataObject;

/**
 * Data source for appointment
 */
@ApplicationScoped
public class AppointmentDataSource extends AbstractDataSource
{
    @Inject
    private IndexingAppointmentService _indexingAppointmentService;

    public AppointmentDataSource( )
    {
    }

    @Inject
    public AppointmentDataSource(
            @ConfigProperty( name = "elasticdata-appointment.appointmentDataSource.id" ) String strDataSourceId,
            @ConfigProperty( name = "elasticdata-appointment.appointmentDataSource.name" ) String strDataSourceName,
            @ConfigProperty( name = "elasticdata-appointment.appointmentDataSource.targetIndexName" ) String strDataSourceTargetIndexName,
            @ConfigProperty( name = "elasticdata-appointment.appointmentDataSource.mappings" ) String strDataSourceMappings,
            @ConfigProperty( name = "elasticdata-appointment.appointmentDataSource.fullIndexingDaemon", defaultValue = "false" ) boolean bFullIndexingDaemon )
    {
        setId( strDataSourceId );
        setName( strDataSourceName );
        setTargetIndexName( strDataSourceTargetIndexName );
        setMappings( strDataSourceMappings );
        setFullIndexingDaemon( bFullIndexingDaemon );
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<String> getIdDataObjects( )
    {
        return AppointmentHome.selectAllAppointmentId( ).stream( ).map( intNumber -> String.valueOf( intNumber ) ).collect( Collectors.toList( ) );

    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<DataObject> getDataObjects( List<String> idList )
    {
        List<Integer> listIdDataObject = idList.stream( ).map( Integer::parseInt ).collect( Collectors.toList( ) );
        return _indexingAppointmentService.buildDataObjects( listIdDataObject );
    }

}
